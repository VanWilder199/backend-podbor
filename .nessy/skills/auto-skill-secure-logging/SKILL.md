---
name: auto-skill-secure-logging
description: Secure logging patterns — LogMasks utility, test-first approach to verify no sensitive data leaks into logs, masked fields for phones/emails
source: auto-skill
extracted_at: '2026-09-27T12:10:00.000Z'
---

# Secure Logging

## Never log (never, not even DEBUG, not even in local profile)

| Data | Where it lives |
|---|---|
| OTP codes | OtpService, NotificationSender |
| Entered OTP by user | VerifyOtpRequest.otp (via ValidationExceptionHandler) |
| JWT access tokens | JwtAuthFilter, AuthResponse |
| Refresh tokens and their hashes | JwtServiceImpl |
| Raw report access tokens | PurchaseServiceImpl (token = direct report access) |
| TOTP secrets, otpauth:// URIs | AdminAuthServiceImpl |
| Admin passwords, password_hash | AdminLoginRequest, ADMINS table |
| Authorization headers (Bearer/Basic) | Filters, webhook auth |
| X-Telegram-Data (initData) | TelegramAuthFilter |
| bePaid webhook body (card data) | BePaidWebhookController |
| Presigned URLs (PUT and GET) | MediaServiceImpl |
| Config secrets (jwt.secret, bepaid.secret-key, etc.) | application.yml |
| Query strings | Future /reports/view?token= |

## LogMasks utility

```java
public final class LogMasks {
    // "+375291234567" -> "+375*****4567"
    public static String phone(String phone) {
        if (phone == null || phone.length() < 8) return phone;
        return phone.substring(0, 4) + "*".repeat(phone.length() - 8) + phone.substring(phone.length() - 4);
    }

    // "ivan.petrov@mail.by" -> "i***@mail.by"
    public static String email(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        if (at <= 1) return email;
        return email.charAt(0) + "***" + email.substring(at);
    }

    // Auto-detects by presence of '@'
    public static String destination(String destination) {
        if (destination == null) return null;
        return destination.contains("@") ? email(destination) : phone(destination);
    }
}
```

**Design rules:**
- Never throws exceptions — logging utility must not crash business code.
- Short values returned as-is (don't mask what can't be identified).
- Null-safe.

## Test-first security verification

**Unit test on impl class** (not integration — @Primary test beans hide the leak):
```java
@ExtendWith(OutputCaptureExtension.class)
class NotificationSenderLoggingTest {
    @Test
    void send_doesNotLogOtpCodeOrFullPhone(CapturedOutput output) {
        new NotificationSender().send(Channel.SMS, "+375291234567", "654321");
        assertThat(output).doesNotContain("654321").doesNotContain("291234567");
    }
}
```

**@WebMvcTest for validation handler:**
```java
@Test
void sendOtp_invalidPhone_rejectedValueIsNotLogged(CapturedOutput output) {
    mockMvc.perform(post("/auth/otp/send")
            .content("{\"phoneNumber\":\"+3752999\"}"))
            .andExpect(status().isBadRequest());
    assertThat(output).doesNotContain("+3752999");
}
```

Pattern: write test → see it fail (red) → fix the code → see it pass (green).

## ValidationExceptionHandler fix

Before: `log.error("Validation failed: {}", ex.getMessage())` — leaks `rejected value [...]` (phone, OTP, email).

After: `log.warn("Validation failed: path={} errors={}", ..., fieldErrors.stream().map(fe -> fe.getField() + ":" + fe.getCode()).toList())` — only field name and error code, no values.

## Log injection prevention

Values from outside (`trackingId`, `X-Request-Id`, av.by URL, s3Key) may contain `\n`, creating fake log lines. JSON format escapes automatically. For text format: truncate length and don't log arbitrary user input on INFO without necessity.
