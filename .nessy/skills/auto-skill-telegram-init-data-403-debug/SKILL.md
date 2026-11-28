---
name: telegram-init-data-403-debug
description: Fix 403 on /inspector/register when Telegram init data validation fails — check header name and hash computation
source: auto-skill
extracted_at: '2026-08-13T12:15:00.000Z'
---

## Problem

POST to `/inspector/register` returns 403 with log: `Rejected X-Telegram-Data: Invalid Telegram authentication`.

## Root Causes

Two common mismatches between the test data generator and `TelegramInitDataValidator`:

### 1. Wrong header name

The `TelegramAuthFilter` reads the header **`X-Telegram-Data`**, not `Telegram-Init-Data`.

```java
// TelegramAuthFilter.java
private static final String HEADER_NAME = "X-Telegram-Data";
```

### 2. Hash computed from URL-encoded value instead of decoded

The validator decodes URL parameters **before** building the `dataCheckString`:

```java
// TelegramInitDataValidator.parseQueryString()
String value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
```

So the hash must be computed from the **decoded** value of `user`, not the URL-encoded one.

**Wrong (what the generator was doing):**
```java
String dataCheckString = "auth_date=" + authDate + "\nuser=" + userEncoded;
```

**Correct:**
```java
String dataCheckString = "auth_date=" + authDate + "\nuser=" + userJson; // decoded JSON
```

## Fix

In `TelegramTestDataGenerator.main()`:

1. Compute `dataCheckString` using the **decoded** `userJson` (not `userEncoded`)
2. Use `X-Telegram-Data` in the curl example output

## Verification

Run the generator, copy the `X-Telegram-Data` header value, and test:

```bash
curl -X POST "http://localhost:8080/inspector/register" \
  -H "Content-Type: application/json" \
  -H "X-Telegram-Data: auth_date=<ts>&user=<encoded>&hash=<hash>" \
  -d '{"fullName":"Иванов Иван","phone":"+79991234567","email":"ivan@test.com"}'
```

The `user` value in the header should remain URL-encoded (for transport), but the **hash** must be computed from the decoded version.
