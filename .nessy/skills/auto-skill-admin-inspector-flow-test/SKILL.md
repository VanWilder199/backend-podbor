---
name: auto-skill-admin-inspector-flow-test
description: Admin inspector integration test patterns — verify/ban state transitions, banned inspector guard, admin auth fixture via AdminTestUtils (project)
source: auto-skill
extracted_at: '2026-09-26T12:00:00.000Z'
---

## Admin Inspector Integration Test Patterns

Integration tests for admin inspector verification/ban endpoints (`/admin/inspectors`). Pattern from `AdminInspectorFlowTest`.

### 1. AdminTestUtils — shared admin auth fixture

Extracted to `utils/AdminTestUtils.java` to avoid duplication across admin tests (`AdminInspectorFlowTest`, `ModerationFlowTest`).

```java
public final class AdminTestUtils {
    private AdminTestUtils() {}

    public static HttpHeaders adminHeaders(
            TestRestTemplate restTemplate,
            String email, String password, String totpSecret
    ) throws CodeGenerationException {
        CodeGenerator codeGenerator = new DefaultCodeGenerator();
        String code = codeGenerator.generate(totpSecret, Instant.now().getEpochSecond() / 30);

        ResponseEntity<AdminAuthResponse> login = restTemplate.postForEntity(
                URI.create("/admin/auth/login"),
                new AdminLoginRequest(email, password, code),
                AdminAuthResponse.class);

        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(login.getBody().accessToken());
        return headers;
    }
}
```

Usage in test:
```java
HttpHeaders headers = AdminTestUtils.adminHeaders(restTemplate, ADMIN_EMAIL, ADMIN_PASSWORD, ADMIN_TOTP_SECRET);
```

### 2. Test class structure

```java
public class AdminInspectorFlowTest extends AbstractIntegrationTest {

    private static final String ADMIN_EMAIL = "admin@example.com";
    private static final String ADMIN_PASSWORD = "password";
    private static final String ADMIN_TOTP_SECRET = "secret";
    private static final String INSPECTOR_EMAIL = "test@test.com";

    private final TestRestTemplate restTemplate;
    private final DSLContext dsl;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;
    private final TestNotificationSender notificationSender;

    @Autowired
    public AdminInspectorFlowTest(TestRestTemplate restTemplate, DSLContext dsl,
                                  JwtService jwtService, PasswordEncoder passwordEncoder,
                                  TestNotificationSender notificationSender) {
        // ...
    }
```

### 3. Fixtures

**Pending inspector ID** — helper to fetch the ID of the pending inspector created in `setUp()`:
```java
private UUID pendingInspectorId() {
    return dsl.select(INSPECTORS.ID).from(INSPECTORS)
            .where(INSPECTORS.STATUS.eq("pending"))
            .fetchOne(INSPECTORS.ID);
}
```

**Status in DB** — verify state change persisted:
```java
private String statusInDb(UUID inspectorId) {
    return dsl.select(INSPECTORS.STATUS).from(INSPECTORS)
            .where(INSPECTORS.ID.eq(inspectorId))
            .fetchOne(INSPECTORS.STATUS);
}
```

**Assert error code** — reusable assertion for ProblemDetail responses:
```java
private void assertErrorCode(ResponseEntity<ProblemDetail> response, HttpStatus status, ErrorCode code) {
    assertThat(response.getStatusCode()).isEqualTo(status);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().getProperties().get("errorCode")).isEqualTo(code.toString());
}
```

**Buyer JWT** — for 403 tests:
```java
private HttpHeaders buyerHeaders() {
    String token = jwtService.generateAccessToken(UUID.randomUUID(), "buyer@example.com", "BUYER");
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return headers;
}
```

**Inspector headers** — for Telegram auth tests:
```java
private HttpHeaders inspectorHeaders() throws Exception {
    String data = InspectorUtils.buildValidInitData(System.currentTimeMillis() / 1000, InspectorUtils.USER_ID);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Telegram-Data", data);
    return headers;
}
```

### 4. Test naming convention

Project convention: `<action>_<condition>_<expectation>` (snake_case):

```java
@Test void listInspectors_withStatusFilter_returnsOnlyPending() { ... }
@Test void verifyInspector_onPending_returnsVerified() { ... }
@Test void verifyInspector_secondVerify_returnsConflict() { ... }
@Test void banInspector_onPending_returnsBanned() { ... }
@Test void banInspector_secondBan_returnsConflict() { ... }
@Test void verifyInspector_nonExistent_returnsNotFound() { ... }
@Test void adminEndpoints_withBuyerJwt_returnsForbidden() { ... }
@Test void bannedInspector_cannotCreateReport_profileStillVisible() { ... }
```

### 5. State transition test patterns

**Verify flow** (pending → verified):
```java
@Test void verifyInspector_onPending_returnsVerified() throws CodeGenerationException {
    UUID inspectorId = pendingInspectorId();

    ResponseEntity<InspectorDto> response = restTemplate.exchange(
            "/admin/inspectors/{id}/verify", HttpMethod.POST,
            new HttpEntity<>(null, adminHeaders()), InspectorDto.class, inspectorId);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody().status()).isEqualTo("verified");
    assertThat(statusInDb(inspectorId)).isEqualTo("verified");
    assertThat(notificationSender.getMessages())
            .anyMatch(m -> m.contains(INSPECTOR_EMAIL) && m.contains("подтверждён"));
}
```

**Re-verify → 409**:
```java
@Test void verifyInspector_secondVerify_returnsConflict() throws CodeGenerationException {
    UUID inspectorId = pendingInspectorId();

    restTemplate.exchange("/admin/inspectors/{id}/verify", HttpMethod.POST,
            new HttpEntity<>(null, adminHeaders()), InspectorDto.class, inspectorId);

    ResponseEntity<ProblemDetail> second = restTemplate.exchange(
            "/admin/inspectors/{id}/verify", HttpMethod.POST,
            new HttpEntity<>(null, adminHeaders()), ProblemDetail.class, inspectorId);

    assertErrorCode(second, HttpStatus.CONFLICT, ErrorCode.INSPECTOR_NOT_PENDING);
}
```

**Ban flow** (pending → banned):
```java
@Test void banInspector_onPending_returnsBanned() throws CodeGenerationException {
    UUID inspectorId = pendingInspectorId();

    ResponseEntity<InspectorDto> response = restTemplate.exchange(
            "/admin/inspectors/{id}/ban", HttpMethod.POST,
            new HttpEntity<>(new BanInspectorRequest("Спам"), adminHeaders()),
            InspectorDto.class, inspectorId);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody().status()).isEqualTo("banned");
    assertThat(notificationSender.getMessages())
            .anyMatch(m -> m.contains(INSPECTOR_EMAIL) && m.contains("Спам"));
}
```

**Cross-boundary test** — banned inspector cannot create reports but can still see profile:
```java
@Test void bannedInspector_cannotCreateReport_profileStillVisible() throws Exception {
    UUID inspectorId = pendingInspectorId();
    dsl.update(INSPECTORS).set(INSPECTORS.STATUS, "banned")
            .where(INSPECTORS.ID.eq(inspectorId)).execute();

    // 1. Cannot create report → 403
    ResponseEntity<ProblemDetail> report = restTemplate.exchange(
            "/inspector/reports", HttpMethod.POST,
            new HttpEntity<>(new RegisterCarReportRequest("https://..."), inspectorHeaders()),
            ProblemDetail.class);
    assertErrorCode(report, HttpStatus.FORBIDDEN, ErrorCode.INSPECTOR_BANNED);

    // 2. Can still see profile → 200
    ResponseEntity<InspectorDto> profile = restTemplate.exchange(
            "/inspector/", HttpMethod.GET,
            new HttpEntity<>(inspectorHeaders()), InspectorDto.class);
    assertThat(profile.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(profile.getBody().status()).isEqualTo("banned");
}
```

### 6. Key patterns

- **Use `InspectorDto.class` not `InspectorDto[]`** — single resource endpoints return a single object, not an array.
- **Verify DB state, not just HTTP status** — `statusInDb()` confirms the UPDATE actually persisted.
- **Verify notifications** — `notificationSender.getMessages()` confirms email was sent with correct content.
- **Cross-boundary tests** — test that a state change in one module (admin verifies/bans) affects behavior in another (inspector cannot create reports). This is the most valuable test type for state transitions.
- **`TestNotificationSender`** — inject via constructor, call `getMessages().clear()` in `@BeforeEach`.
- **`@Autowired` on constructor** — consistent with other tests in the project.
