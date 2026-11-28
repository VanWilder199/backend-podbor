---
name: bepaid-webhook-auth-verify-basic
description: Verify bePaid webhook HTTP Basic Auth using MessageDigest.isEqual, read raw body as String before auth check, return 200 silently for unparseable bodies to prevent retry loops
source: auto-skill
extracted_at: '2026-09-07T10:30:00.000Z'
---

## Pattern: Webhook auth before body trust

For **untrusted external webhook endpoints** (`.permitAll()`), authentication must be verified **before** the body is parsed. This ensures the secret is checked before any trust is placed in the payload.

### Why `@RequestBody String`, not `@RequestBody BePaidWebhookPayload`

Spring deserializes `@RequestBody T dto` **in the controller, before your service method runs**. If you use a typed DTO:

1. Spring parses the body first (even if it's garbage).
2. Then your service method runs — but auth check never gets to run first.
3. If parsing fails, Spring throws `HttpMessageNotReadableException` → generic 400, bypassing your auth logic entirely.

Using `@RequestBody String rawBody` gives you the raw text without parsing, so **you control the order**: auth first, then parse.

### Implementation

```java
@Transactional
@Override
public void handleWebhook(String rawBody, String authorizationHeader) {
    verifyBasicAuth(authorizationHeader);          // 1. auth FIRST

    BePaidWebhookPayload payload = parseBody(rawBody);  // 2. then parse

    if (payload == null) {
        return;   // logged in parseBody, return 200 to prevent bePaid retry loop
    }

    // ... rest of processing
}

private void verifyBasicAuth(String authorizationHeader) {
    String expected = Base64.getEncoder().encodeToString(
            (shopId + ":" + secretKey).getBytes(StandardCharsets.UTF_8));

    String received = null;
    if (authorizationHeader != null && authorizationHeader.startsWith("Basic ")) {
        received = authorizationHeader.substring("Basic ".length()).trim();
    }

    boolean matches = received != null
            && MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    received.getBytes(StandardCharsets.UTF_8));

    if (!matches) {
        throw new AppException(ErrorCode.INVALID_WEBHOOK_SIGNATURE);
    }
}

private BePaidWebhookPayload parseBody(String rawBody) {
    try {
        return objectMapper.readValue(rawBody, BePaidWebhookPayload.class);
    } catch (JsonProcessingException e) {
        logger.warn("Unparseable bePaid webhook body: {}", e.getMessage());
        return null;
    }
}
```

## Key details

### `MessageDigest.isEqual` — constant-time comparison

`String.equals` returns early on the first mismatch, enabling **timing attacks** — an attacker can brute-force credentials one character at a time by measuring comparison duration. `MessageDigest.isEqual` always checks all bytes, making timing identical regardless of where the mismatch is. This is the same pattern used in `TelegramInitDataValidator.verifyHash()`.

### Return 200 silently for unparseable bodies

If `parseBody` returns `null` (bad JSON), **return from the method** — do NOT throw. The controller returns HTTP 200, and bePaid considers delivery successful, **stopping retries**. If you throw an exception, bePaid sees a non-2xx response and will **retry the same bad payload indefinitely**.

This applies to all "not our payload" cases in the webhook handler:
- `idempotencyService.claim()` returns `false` (already processed) → `return;`
- Purchase not found by `trackingId` → log + `return;`
- Unknown status → log + `return;`

### `@Value` on constructor parameters, not fields

When injecting config values via `@Value`, put the annotation on **constructor parameters**, not `final` fields. `@Value` on `final` fields is ignored (Spring can't set final fields via reflection), and unannotated constructor parameters have no bean to bind to.

```java
// WRONG — @Value on final field is ignored, constructor param has no binding
@Value("${bepaid.shop-id}")
public final String shopId;

// CORRECT — @Value on constructor parameter
public PurchaseServiceImpl(
        ...,
        @Value("${bepaid.shop-id}") String shopId,
        @Value("${bepaid.secret-key}") String secretKey
) {
    this.shopId = shopId;
    this.secretKey = secretKey;
}
```

### Common enum pitfalls

When adding error codes, check both the enum name AND the string-code inside:

```java
// WRONG — enum name correct but string-code has typo
INVALID_WEBHOOK_SIGNATURE(
        "IVALID_WEBHOOK_SIGNATURE",   // ← typo goes out to clients in ProblemDetail
        "Invalid webhook signature",
        HttpStatus.BAD_REQUEST        // ← 400 instead of 401 for auth failure
),

// CORRECT
INVALID_WEBHOOK_SIGNATURE(
        "INVALID_WEBHOOK_SIGNATURE",
        "Invalid webhook signature",
        HttpStatus.UNAUTHORIZED
),
```

The string-code is what appears in the API response body (ProblemDetail), so a typo there is a wire-facing bug even if the code compiles.
