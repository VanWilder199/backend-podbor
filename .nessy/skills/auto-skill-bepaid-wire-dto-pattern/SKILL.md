---
name: bepaid-wire-dto-pattern
description: Wire-DTOs for external API integration — nested records mirroring JSON, @JsonNaming(SnakeCaseStrategy), separate package from domain DTOs
source: auto-skill
extracted_at: '2026-09-06T11:31:26.290Z'
---

## Wire-DTOs for external API integration

When integrating with an external API (bePaid, Av.by, etc.), create **wire-DTOs** that mirror the exact JSON structure of the external API. These are transport objects — no business logic, just data.

### 1. Placement — separate package per external integration

```
src/main/java/by/marketplace/purchase/bepaid/
├── BePaidCheckoutRequest.java
├── BePaidCheckoutResponse.java
├── BePaidCheckoutStatusResponse.java
├── BePaidWebhookPayload.java
└── BePaidClient.java          ← client that uses these DTOs
```

**Why separate from `dto/`:** wire-DTOs describe the **external API's** JSON shape (you don't control it), while `dto/` describes **your own API** (you control it). Mixing them causes naming collisions and conceptual confusion.

### 2. Nested records mirror nested JSON

If the external JSON is nested, use nested records:

```json
{
  "checkout": {
    "transaction_type": "payment",
    "settings": { "notification_url": "..." },
    "order": { "amount": 150000 }
  }
}
```

```java
public record BePaidCheckoutRequest(Checkout checkout) {
    public record Checkout(String transactionType, Settings settings, Order order) {
        public record Settings(String notificationUrl) {}
        public record Order(long amount) {}
    }
}
```

**Rule:** structure of Java records = structure of JSON. Each nested object gets a nested record.

### 3. camelCase ↔ snake_case mapping with @JsonNaming

External APIs often use `snake_case` while Java uses `camelCase`. Use `@JsonNaming` on **every** record (including nested ones) to auto-map:

```java
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record BePaidCheckoutRequest(Checkout checkout) {
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Checkout(String transactionType, ...) {}
}
```

This tells Jackson: `transactionType` (Java) ↔ `transaction_type` (JSON). Without it, Jackson won't find the fields.

**Why on every nested record:** each nested record is a separate JSON object. Jackson needs the annotation on each one independently.

### 4. Amount handling — use `long`, not `double`

External payment APIs typically send amounts in **minor units** (kopecks) as integers:

```java
public record Order(String currency, long amount, ...) {}
```

- `long` — matches `BIGINT` in DB, matches integer in JSON;
- `double`/`float` — **never** for money (floating-point precision issues);
- No conversion needed — your DB already stores prices in kopecks.

### 5. RestClient usage pattern

```java
@Component
public class BePaidClient {
    private final RestClient restClient;  // bean from BePaidConfig

    public BePaidClient(RestClient bePaidRestClient) {
        this.restClient = bePaidRestClient;  // param name = bean name
    }

    public BePaidCheckoutResponse createCheckout(UUID purchaseId, long amountByn, String description) {
        BePaidCheckoutRequest request = new BePaidCheckoutRequest(
            new BePaidCheckoutRequest.Checkout("payment", true, settings, order)
        );

        try {
            return restClient.post()
                    .uri("/ctp/api/checkouts")
                    .body(request)
                    .retrieve()
                    .body(BePaidCheckoutResponse.class);
        } catch (RestClientException e) {
            throw new AppException(ErrorCode.BEPAID_REQUEST_FAILED);
        }
    }

    public BePaidCheckoutStatusResponse getCheckoutStatus(String token) {
        try {
            return restClient.get()
                    .uri("/ctp/api/checkouts/{token}", token)
                    .retrieve()
                    .body(BePaidCheckoutStatusResponse.class);
        } catch (RestClientException e) {
            throw new AppException(ErrorCode.BEPAID_REQUEST_FAILED);
        }
    }
}
```

Key points:
- `.uri(path, params)` — baseUrl is already in the RestClient bean; path is relative; params substitute `{placeholders}`;
- `.body(request)` — Jackson auto-serializes; `.body(ResponseClass.class)` — Jackson auto-deserializes;
- `catch (RestClientException e)` — catches **both** HTTP errors (4xx/5xx) and network errors (timeout, DNS) in one catch;
- Convert to domain `AppException` — don't leak Spring internals to callers.

### 6. Webhook payload handling

Incoming webhooks are raw JSON POST bodies. Deserialize manually (not via `@RequestBody`):

```java
@PostMapping("/webhooks/bepaid")
public ResponseEntity<Void> handle(@RequestBody String rawBody,
                                   @RequestHeader("Authorization") String authHeader) {
    // Verify auth manually (Basic Auth check)
    // Parse JSON manually via ObjectMapper
    BePaidWebhookPayload payload = objectMapper.readValue(rawBody, BePaidWebhookPayload.class);
    // Process payload.transaction.status()
}
```

**Why manual parsing:** the controller needs the raw body string for auth verification AND JSON parsing. Using `@RequestBody` on a DTO would consume the stream before auth check.

### 7. Common pitfalls

- **Missing `@JsonNaming` on nested records** — Jackson won't map fields in nested objects without it on each nested record;
- **Using `fetchOne()` for existence check** — returns `Record` (or null), not boolean. Use `selectExists(...).fetchOne().value()` for boolean;
- **`catch (RestClientResponseException e)` only** — misses network errors. Use `RestClientException` to catch both;
- **Full URL in `.uri()`** — baseUrl is already configured in the RestClient bean; pass relative path only;
- **Mixing wire-DTOs with domain DTOs** — keep them in separate packages (`bepaid/` vs `dto/`).
