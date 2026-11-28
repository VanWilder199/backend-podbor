---
name: auto-skill-external-api-client-pattern
description: Implement external API client following BePaid pattern — Properties + Config + Client + Impl, RestClient with defaultUriVariables, HTTP 200 errors-in-body, retry 3x, async wrapper (project)
source: auto-skill
extracted_at: '2026-09-27T10:28:53.286Z'
---

## External API Client — 4-file pattern

When integrating any external API (UniSender, bePaid, etc.), follow this exact 4-file structure:

### File 1: `config/properties/ApiProperties.java` (or `config/ApiProperties.java`)

```java
@ConfigurationProperties(prefix = "unisender")
public record UnisenderProperties(
    String apiKey,
    @DefaultValue("ru") String region,
    @DefaultValue("MyCompany") String smsSender,
    @DefaultValue("") String senderName,
    @DefaultValue("") String senderEmail,
    @DefaultValue("") String emailListId
) {}
```

**Why record:** Immutable, Spring Boot 3.x friendly, no setter boilerplate.

### File 2: `config/ApiConfig.java`

```java
@Slf4j
@Configuration
public class UnisenderConfig {

    @Bean
    public RestClient unisenderRestClient(UnisenderProperties properties) {
        return RestClient.builder()
            .baseUrl("https://api.unisender.com/" + properties.region() + "/api")
            .defaultUriVariables(Map.of("apiKey", properties.apiKey()))
            .requestInterceptor((request, body, execution) -> {
                long start = System.nanoTime();
                try {
                    ClientHttpResponse response = execution.execute(request, body);
                    log.info("unisender call: method={} path={} status={} durationMs={}",
                        request.getMethod(), request.getURI().getPath(),
                        response.getStatusCode().value(), (System.nanoTime() - start) / 1_000_000);
                    return response;
                } catch (IOException e) {
                    log.error("unisender call failed: method={} path={}",
                        request.getMethod(), request.getURI().getPath(), e);
                    throw e;
                }
            })
            .defaultHeader("Content-Type", "application/json")
            .defaultHeader("Accept", "application/json")
            .build();
    }
}
```

**Key trick:** `defaultUriVariables` for `api_key` — avoids passing it in every method call.

### File 3: `api/ApiClient.java`

```java
@Slf4j
@Component
public class UniSenderClient {
    private final RestClient restClient;
    private final UnisenderProperties properties;

    public UniSenderClient(RestClient unisenderRestClient, UnisenderProperties properties) {
        this.restClient = unisenderRestClient;
        this.properties = properties;
    }

    public UniSenderResponse sendSms(String phone, String text) {
        String uri = "/sendSms?format=json&api_key={apiKey}&phone={phone}&sender={sender}&text={text}";
        try {
            return restClient.get()
                .uri(uri, Map.of("phone", phone, "sender", properties.smsSender(), "text", text))
                .retrieve()
                .body(UniSenderResponse.class);
        } catch (RestClientResponseException e) {
            log.error("unisender sendSms failed: phone={}, status={}, body={}",
                phone, e.getStatusCode(), truncate(e.getResponseBodyAsString()), e);
            throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendSms failed", e);
        } catch (RestClientException e) {
            log.error("unisender sendSms failed: phone={}", phone, e);
            throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendSms failed", e);
        }
    }

    public UniSenderResponse sendEmail(String to, String subject, String htmlBody) {
        String uri = "/sendEmail?format=json&api_key={apiKey}&email={email}&sender_name={senderName}&sender_email={senderEmail}&subject={subject}&body={body}&list_id={listId}";
        try {
            return restClient.get()
                .uri(uri, Map.of(
                    "email", to,
                    "senderName", properties.senderName(),
                    "senderEmail", properties.senderEmail(),
                    "subject", subject,
                    "body", htmlBody,
                    "listId", properties.emailListId()
                ))
                .retrieve()
                .body(UniSenderResponse.class);
        } catch (RestClientResponseException e) {
            log.error("unisender sendEmail failed: to={}, status={}, body={}",
                to, e.getStatusCode(), truncate(e.getResponseBodyAsString()), e);
            throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendEmail failed", e);
        } catch (RestClientException e) {
            log.error("unisender sendEmail failed: to={}", to, e);
            throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendEmail failed", e);
        }
    }

    private String truncate(String value) {
        if (value == null) return null;
        return value.length() <= 500 ? value : value.substring(0, 500) + "...";
    }
}
```

**Why RestClientException split:** `RestClientResponseException` → log status code + body (useful for debugging); `RestClientException` → log only context (network-level failures, no body).

### File 4: `notification/impl/NotificationSender.java` (implements `NotificationSender` interface)

```java
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationSender implements by.marketplace.notification.NotificationSender {

    private final UniSenderClient uniSenderClient;
    private final UnisenderProperties properties;

    @Override
    @Async("otpTaskExecutor")
    public void sendOtpAsync(Long otpId, Channel channel, String destination, String code) {
        try {
            log.info("Sending OTP notification: id={}, destination={}, channel={}",
                otpId, LogMasks.destination(destination), channel);
            send(channel, destination, code);
            log.info("OTP notification sent successfully: id={}", otpId);
        } catch (Exception e) {
            log.error("Failed to send OTP notification: id={}", otpId, e);
        }
    }

    @Override
    public void send(Channel channel, String destination, String code) {
        switch (channel) {
            case SMS -> uniSenderClient.sendSms(destination, code);
            case EMAIL -> uniSenderClient.sendEmail(destination, "Ваш OTP-код", code);
        }
    }

    @Override
    public void notify(Channel channel, String destination, String message) {
        switch (channel) {
            case SMS -> uniSenderClient.sendSms(destination, message);
            case EMAIL -> uniSenderClient.sendEmail(destination, "Уведомление", message);
        }
    }
}
```

## Error handling for APIs that return HTTP 200 with errors in body

Some APIs (UniSender, etc.) always return HTTP 200 — errors are in the JSON body:

```java
public record UniSenderResponse(JsonNode result, String error, String code) {}
```

After `.retrieve().body(...)`, check:
```java
if (response.error() != null) {
    log.error("unisender API error: code={}, message={}", response.code(), response.error());
    throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, response.error());
}
```

## Retry 3× on 5xx

Manual retry loop in the client (no new dependencies):

```java
public UniSenderResponse sendSms(String phone, String text) {
    int maxRetries = 3;
    for (int attempt = 1; attempt <= maxRetries; attempt++) {
        try {
            return doSendSms(phone, text);  // actual HTTP call
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is5xxServerError() && attempt < maxRetries) {
                log.warn("unisender retry attempt {}/{}", attempt, maxRetries, e);
                try { Thread.sleep(backoffMillis(attempt)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            } else {
                throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendSms failed", e);
            }
        } catch (RestClientException e) {
            if (attempt < maxRetries) {
                log.warn("unisender retry attempt {}/{}", attempt, maxRetries, e);
                try { Thread.sleep(backoffMillis(attempt)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            } else {
                throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendSms failed", e);
            }
        }
    }
    throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendSms failed");
}

private long backoffMillis(int attempt) {
    return 500L * (1L << (attempt - 1)); // 500, 1000, 2000
}
```

## Separate DTOs for different response shapes

When an API returns **structurally different** `result` types for different methods (e.g. `sendSms` returns an object `{"result":{"sms_id":123}}`, `sendEmail` with `error_checking=1` returns an array `{"result":[{...}]}`), **do NOT try to fit both into one DTO** — Jackson will fail trying to map an object into `List`.

Use **two separate response DTOs**, one per API method:

```java
// UniSenderSmsResponse — for sendSms (result is an object)
public record UniSenderSmsResponse(
    Result result,
    String error,
    String code
) {
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Result(Long smsId) {}
}

// UniSenderResponse — for sendEmail (result is an array)
public record UniSenderResponse(
    List<UniSenderResultItem> result,
    String error,
    String code
) {
    public record UniSenderResultItem(
        Integer index, String email, String id, List<UniSenderError> errors
    ) {}
    public record UniSenderError(String code, String message) {}
}
```

**Why:** Jackson cannot deserialize `{"result":{"sms_id":123}}` into `List<...>` — it throws a mapping error. Two DTOs = no ambiguity.

## Two-level error checking

Some APIs (UniSender) have errors on **two levels**:
1. **API-level**: `{"error":"...","code":"..."}` — invalid key, bad request
2. **Per-item level**: inside `result[]` — individual recipient failures

Always check **both**:

```java
public void sendEmail(String to, String subject, String htmlBody) {
    UniSenderResponse r = execute(() -> restClient.get()
        .uri(uri, params).retrieve().body(UniSenderResponse.class));
    checkApiError(r.error(), r.code(), "sendEmail");  // level 1
    checkResultErrors(r, to);                          // level 2
}

private void checkApiError(String error, String code, String op) {
    if (error != null) {
        log.error("{} API error: code={}, message={}", op, code, error);
        throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, error);
    }
}

private void checkResultErrors(UniSenderResponse r, String to) {
    if (r.result() == null) return;
    r.result().stream()
        .flatMap(item -> item.errors() == null ? Stream.empty() : item.errors().stream())
        .forEach(err -> log.error("sendEmail error for {}: code={}, message={}",
            to, err.code(), err.message()));
    if (r.result().stream().anyMatch(item -> item.errors() != null && !item.errors().isEmpty())) {
        throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "sendEmail failed");
    }
}
```

## Common pitfalls

- **`sender_email` must be confirmed** in the UniSender web interface — otherwise `unchecked_sender_email`.
- **`list_id` is mandatory** for sendEmail — create a list in the web UI first.
- **`region`** — determine from your account (check web UI or docs; for BY accounts usually `ru`).
- **`api_key` in query params** — always log the masked key, never the full value.
- **URL encoding** — RestClient `.uri(uri, Map.of(...))` handles encoding automatically.
- **Body-only HTML** — sendEmail expects only `<body>` content, not full `<html><head>...</head><body>...</body></html>`.
