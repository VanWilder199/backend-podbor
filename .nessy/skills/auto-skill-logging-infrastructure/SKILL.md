---
name: auto-skill-logging-infrastructure
description: Spring Boot 3.4+ logging infrastructure — RequestLoggingFilter, MDC traceId, structured logging, TaskDecorator for async MDC propagation
source: auto-skill
extracted_at: '2026-09-27T12:10:00.000Z'
---

# Logging Infrastructure

## Overview

Full logging stack for Spring Boot 3.4+ applications: traceId via MDC, structured JSON in prod, async MDC propagation, level-based logging.

## Components

### 1. RequestLoggingFilter — traceId + access log

```java
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {

    public static final String TRACE_ID = "traceId";
    public static final String CLIENT_IP = "clientIp";
    private static final String HEADER = "X-Request-Id";
    private static final Pattern VALID_ID = Pattern.compile("^[A-Za-z0-9-]{8,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = resolveTraceId(request.getHeader(HEADER));
        MDC.put(TRACE_ID, traceId);
        MDC.put(CLIENT_IP, request.getRemoteAddr());
        response.setHeader(HEADER, traceId);

        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long durationMs = (System.nanoTime() - start) / 1_000_000;
            log.info("HTTP {} {} status={} durationMs={}",
                    request.getMethod(), request.getRequestURI(), response.getStatus(), durationMs);
            MDC.clear();
        }
    }

    private static String resolveTraceId(String header) {
        return header != null && VALID_ID.matcher(header).matches()
                ? header
                : UUID.randomUUID().toString();
    }
}
```

**Key decisions:**
- `getRequestURI()` — never `getRequestURL()` + `getQueryString()`. Query strings may contain tokens (e.g. `/reports/view?token=...`).
- `@Order(HIGHEST_PRECEDENCE)` — runs before `springSecurityFilterChain` (order -100), so 401/403 also get logged.
- `MDC.clear()` in `finally` — Tomcat reuses threads; without clear, `userId` from one request "sticks" to the next.
- `X-Request-Id` validation prevents log injection (newline or 10KB garbage in header).

### 2. MDC in auth filters

**JwtAuthFilter** (after `setAuthentication`):
```java
MDC.put("ADMIN".equals(role) ? "adminId" : "userId", userId.toString());
```

Split catch: `ExpiredJwtException` → DEBUG (normal cycle), other `JwtException` → WARN with `reason = e.getClass().getSimpleName()`.

**TelegramAuthFilter** (after `setAuthentication`):
```java
MDC.put("tgUserId", String.valueOf(user.id()));
```

Split catch: `TELEGRAM_AUTH_EXPIRED` → DEBUG, `TELEGRAM_AUTH_INVALID` → WARN with `errorCode`.

**Note:** Don't make filters `@Component` — they're created via `new` in `SecurityConfig`. If they become beans, Boot registers them twice.

### 3. TaskDecorator for async MDC propagation

```java
executor.setTaskDecorator(runnable -> {
    Map<String, String> context = MDC.getCopyOfContextMap();
    return () -> {
        if (context != null) MDC.setContextMap(context);
        try { runnable.run(); } finally { MDC.clear(); };
    };
});
```

Place **before** `executor.initialize()`. Copy taken in request thread at task submission time; restored in pool thread.

### 4. Structured logging config

**application.yml** (base):
```yaml
logging:
  level:
    root: INFO
    by.marketplace: INFO
    org.springframework.security: WARN
    org.jooq.tools.LoggerListener: INFO   # never DEBUG outside local
    org.jooq.Constants: WARN
    software.amazon.awssdk: WARN
    software.amazon.awssdk.request: WARN
  pattern:
    correlation: "[%X{traceId:-}] [%X{userId:-}%X{adminId:-}%X{tgUserId:-}%X{job:-}] "
```

**application-prod.yml**:
```yaml
logging:
  structured:
    format:
      console: ecs          # ecs / logstash / gelf
    ecs:
      service:
        name: marketplace
        environment: prod
  level:
    by.marketplace: INFO
```

Spring Boot 3.4+ built-in structured logging — no `logstash-logback-encoder` dependency needed. MDC keys automatically become JSON fields.

### 5. MDC for schedulers

```java
@Scheduled(cron = "0 */15 * * * *")
public void reconcile() {
    MDC.put("job", "bepaid-reconcile");
    MDC.put(RequestLoggingFilter.TRACE_ID, UUID.randomUUID().toString());
    try {
        // ... work
    } finally {
        MDC.clear();
    }
}
```

No HTTP request → no traceId. Generate one per run so all log lines in a scheduler invocation are linked.

## Log level strategy

- **5xx errors** → ERROR (with cause stacktrace)
- **401/403** → WARN
- **4xx (404, 409)** → INFO (normal API behavior)

## TraceId in ProblemDetail

Add `traceId` to every error response body:
```java
problemDetail.setProperty("traceId", MDC.get(RequestLoggingFilter.TRACE_ID));
```

User sends screenshot with `traceId` → find access log line, business logic, and stacktrace instantly.
