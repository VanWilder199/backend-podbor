---
name: otp-async-notification-taskexecutor
description: Implement OTP notification using TaskExecutor @Async instead of @Scheduled polling — avoids long DB locks, complex locking, and scheduler complexity
source: auto-skill
extracted_at: '2026-08-09T06:33:15.512Z'
---

## Pattern: Async OTP Notification with TaskExecutor

When you need to send OTP notifications asynchronously without blocking the HTTP response, use `TaskExecutor` with `@Async` instead of `@Scheduled` polling.

### Why TaskExecutor over Scheduler

| Approach | Lock duration | Complexity | User wait time |
|---|---|---|---|
| `@Scheduled` polling | 50 rows × 100s = 5000s | High (FOR UPDATE, SKIP LOCKED, parallelStream) | Up to 5s (polling interval) |
| `@Async` TaskExecutor | 1 row × 2s = 2s | Low | Near-instant |

### Flow

```
User → POST /auth/otp/send
         │
         ▼
    OtpService.sendOtp() @Transactional
         │
         ├─ rateLimiter.tryConsumer() [REQUIRES_NEW]
         ├─ INSERT otp_codes (no status field!)
         └─ notificationService.sendOtpAsync() ← submit!
         │
         ← HTTP 202 OK (~50ms)

         │ (async, ~0.1s later)
         ▼
    NotificationService.sendOtpAsync()
         │
         ├─ sendOtp() → HTTP to SMS provider (2s)
         └─ log result (no status UPDATE needed!)
```

### Key insight: No status field needed

In `@Async` architecture, `status` column is **unnecessary**:

- `verifyOtp()` checks only: `consumed_at IS NULL` AND `expires_at > now()`
- Status was only needed for scheduler polling (`WHERE status='PENDING'`)
- Race condition between INSERT and async send is ~50-100ms — user cannot enter 6-digit code that fast

```java
// verifyOtp() — no status check
OtpCodesRecord otp = dsl.selectFrom(OTP_CODES)
    .where(OTP_CODES.DESTINATION.eq(destination))
    .and(OTP_CODES.CONSUMED_AT.isNull())
    .and(OTP_CODES.EXPIRES_AT.gt(OffsetDateTime.now()))
    .fetchOne();
```

If migration to TaskExecutor already added `status`/`last_attempt_at`/`retry_count` to DB:

```sql
ALTER TABLE otp_codes DROP COLUMN IF EXISTS status;
ALTER TABLE otp_codes DROP COLUMN IF EXISTS last_attempt_at;
DROP INDEX IF EXISTS idx_otp_codes_status_pending;
```

### Executor Config

```java
@Configuration
public class OtpExecutorConfig {
    private static final Logger logger = LoggerFactory.getLogger(OtpExecutorConfig.class);

    @Bean
    public ThreadPoolTaskExecutor otpTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(5);
        executor.setMaxPoolSize(10);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("otp-notification-");
        executor.setRejectedExecutionHandler((r, exec) -> {
            logger.error("OTP queue full! Active: {}, Queue: {}, Pool: {}",
                exec.getActiveCount(), exec.getQueue().size(), exec.getPoolSize());
            throw new RuntimeException("OTP notification queue full");
        });
        executor.initialize();
        return executor;
    }
}
```

### Sizing the pool (I/O-bound tasks)

```
Threads = N_cpu × U_cpu × (1 + W/C)

Where:
  N_cpu = CPU cores
  U_cpu = target utilization (0.7-0.9)
  W/C = wait/compute ratio

Example: 4 cores × 0.8 × (1 + 2000ms/50ms) = ~131 (theoretical max)

Practical MVP:
  corePoolSize: 5  (~10 OTP/min baseline)
  maxPoolSize: 10-20  (~50 OTP/min peak)
  queueCapacity: 100  (1-2 min buffer)
```

**Constraints:**
- `maxPoolSize ≤ HikariCP maximumPoolSize` (connection pool bottleneck)
- After threshold, adding threads doesn't help — bottleneck is external API

### Enable async in Application

```java
@SpringBootApplication
@EnableAsync  // NOT @EnableScheduling
public class Application { ... }
```

### OtpService.sendOtp()

```java
@Transactional
public void sendOtp(Channel channel, String destination) {
    rateLimiter.tryConsumer(channel, destination);  // REQUIRES_NEW

    String code = String.format("%06d", RANDOM.nextInt(1_000_000));

    Long otpId = dsl.insertInto(OTP_CODES)
        .set(OTP_CODES.CHANNEL, channel.toString())
        .set(OTP_CODES.DESTINATION, destination)
        .set(OTP_CODES.CODE, code)       // plain text for MVP
        .set(OTP_CODES.EXPIRES_AT, OffsetDateTime.now().plusMinutes(5))
        .returning(OTP_CODES.ID)
        .fetchOne()
        .getId();

    logger.info("OTP created: id={}, destination={}, channel={}", otpId, destination, channel);

    // Async — returns immediately, background task runs after commit
    notificationService.sendOtpAsync(otpId, channel, destination, code);
}
```

### NotificationService.sendOtpAsync()

```java
@Async("otpTaskExecutor")
public void sendOtpAsync(Long otpId, Channel channel, String destination, String code) {
    try {
        logger.info("Sending OTP notification: id={}, destination={}, channel={}",
            otpId, destination, channel);
        sendOtp(channel, destination, code);  // HTTP to SMS/Email provider
        logger.info("OTP notification sent successfully: id={}", otpId);
    } catch (Exception e) {
        logger.error("Failed to send OTP notification: id={}", otpId, e);
        // No status UPDATE — just log. User can request new OTP.
    }
}
```

### verifyOtp() — no status check

```java
OtpCodesRecord otp = dsl.selectFrom(OTP_CODES)
    .where(OTP_CODES.DESTINATION.eq(destination))
    .and(OTP_CODES.CONSUMED_AT.isNull())
    .and(OTP_CODES.EXPIRES_AT.gt(OffsetDateTime.now()))
    .limit(1)
    .forUpdate()
    .fetchOne();

if (otp == null) {
    throw new AppException(ErrorCode.OTP_EXPIRED);
}
```

### Key decisions

1. **Plain text OTP in DB** — needed because async task needs the code. For production, use AES encryption instead of BCrypt hash.
2. **No retry_count** — if send fails, user requests new OTP. No automatic retry.
3. **No scheduler** — `@Async` is simpler and faster. No polling interval.
4. **No FOR UPDATE** — each async task is independent, no row locking needed.
5. **No parallelStream** — ThreadPoolTaskExecutor handles concurrency.
6. **No status column** — not needed for async flow. Only `consumed_at` and `expires_at` matter.

### What to delete when switching

- ❌ `OtpNotificationScheduler`
- ❌ `@EnableScheduling`
- ❌ `status` column
- ❌ `last_attempt_at` column
- ❌ `retry_count` column
- ❌ `idx_otp_codes_status_pending` index
- ❌ `parallelStream()`
- ❌ `FOR UPDATE SKIP LOCKED`

### Transaction safety

The `@Async` method runs in a **new thread** after `sendOtp()` returns. The caller's transaction commits before the async method starts (in most cases). For absolute safety, use `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)` — but for MVP, direct `@Async` is sufficient.

### Testing pattern

#### TestNotificationSender (mock for tests)

```java
@Component
@Primary  // ← Spring uses this over NotificationSenderImpl in tests
public class TestNotificationSender implements NotificationSender {
    private String lastCode;

    @Override
    public void send(Channel channel, String destination, String code) {
        this.lastCode = code;
    }

    @Override
    public void sendOtpAsync(Long otpId, Channel channel, String destination, String code) {
        send(channel, destination, code);
    }

    public String getLastCode() { return lastCode; }
}
```

**Why `@Primary`:** Spring sees two implementations (`NotificationSenderImpl` + `TestNotificationSender`). `@Primary` tells Spring to use the test version by default.

#### Constructor injection in tests (preferred over @Autowired)

```java
class AuthFlowTest extends AbstractIntegrationTest {
    private final TestRestTemplate restTemplate;
    private final TestNotificationSender notificationSender;
    private final DSLContext dsl;
    private final String destination = "+37529" + System.currentTimeMillis() % 10000;

    // Spring auto-injects via constructor
    AuthFlowTest(TestRestTemplate restTemplate,
                 TestNotificationSender notificationSender,
                 DSLContext dsl) {
        this.restTemplate = restTemplate;
        this.notificationSender = notificationSender;
        this.dsl = dsl;
    }

    @Test
    void testFullAuthFlow() {
        // 1. POST /auth/otp/send → 202
        var sendResponse = restTemplate.postForEntity("/auth/otp/send",
            new SendOtpRequest(null, destination), Void.class);
        assertThat(sendResponse.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        // 2. Get code from mock
        String code = notificationSender.getLastCode();
        assertThat(code).hasSize(6);

        // 3. POST /auth/otp/verify → 200 + tokens
        var verifyResponse = restTemplate.postForEntity("/auth/otp/verify",
            new VerifyOtpRequest(destination, Channel.SMS, code), AuthResponse.class);
        assertThat(verifyResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 4. GET /users/me without token → 401
        // 5. GET /users/me with token → 200
        // 6. POST /auth/refresh → 200 (new tokens)
        // 7. POST /auth/refresh same token → 401
    }
}
```

**Why constructor injection:** Fields are `final`, dependencies are explicit, easier to test manually with mocks.

**Why not `@Autowired` in abstract base class:** Spring creates instances via default constructor, not your custom one. Constructor injection in the test class itself works because Spring Boot auto-detects single constructors.

### Troubleshooting

**Testcontainers Docker socket error on macOS:**
```bash
sudo chmod 666 /var/run/docker.sock
```
Or skip tests: `./gradlew clean bootRun -x test`

**Queue full errors** (check logs):
```
ERROR OtpExecutorConfig - OTP queue full! Active: 5, Queue: 50, Pool: 5
```
**Fix:** Increase `maxPoolSize` and `queueCapacity`.

**Connection pool exhaustion:**
If `maxPoolSize(executor) > HikariCP maximumPoolSize`, threads wait for connections.
**Fix:** Keep `maxPoolSize ≤ HikariCP maximumPoolSize`.

**@Async not working:**
Make sure `@EnableAsync` is on `Application.java` (not `@EnableScheduling`).
